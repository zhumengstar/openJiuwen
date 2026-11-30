import type { PGMigration } from '../pg';

/**
 * 042_rls_tenant_isolation
 *
 * SEC-003 M3（Task 7）：六张租户表启用行级安全（RLS）作为 repo 谓词之外的
 * 第二道闸（纵深防御）。policy tenant_isolation：
 *   USING / WITH CHECK =
 *     coalesce(current_setting('app.current_org', true), '*') = '*'
 *     OR tenant_id = current_setting('app.current_org', true)
 * 连接默认 GUC '*'（pg.ts pool connect 钩子）→ none/系统路径（cron 调度、
 * 播种、migration、裸 SQL）行为零变化；forTenant 事务内 set_config 收窄到
 * 本租户（rls-query.ts）。agent_skills 的 USING 追加共享第三支
 * source IN ('builtin','plugin','hub')（共享读；WITH CHECK 不加 —— 租户
 * 事务只许写本租户行）。FORCE：表主（非超户部署，如云 PG 应用角色）同样
 * 受 RLS 约束。钩子失败 fail-open：GUC 缺省时 coalesce 回 '*' 放行。
 */
export const migration: PGMigration = {
  version: 42,
  name: 'rls_tenant_isolation',
  sql: `
CREATE INDEX IF NOT EXISTS idx_sessions_tenant_id ON sessions(tenant_id);
ALTER TABLE sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE sessions FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON sessions;
CREATE POLICY tenant_isolation ON sessions
  USING (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  )
  WITH CHECK (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  );

CREATE INDEX IF NOT EXISTS idx_knowledge_bases_tenant_id ON knowledge_bases(tenant_id);
ALTER TABLE knowledge_bases ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_bases FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON knowledge_bases;
CREATE POLICY tenant_isolation ON knowledge_bases
  USING (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  )
  WITH CHECK (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  );

CREATE INDEX IF NOT EXISTS idx_agent_skills_tenant_id ON agent_skills(tenant_id);
ALTER TABLE agent_skills ENABLE ROW LEVEL SECURITY;
ALTER TABLE agent_skills FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON agent_skills;
CREATE POLICY tenant_isolation ON agent_skills
  USING (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
    OR source IN ('builtin','plugin','hub')
  )
  WITH CHECK (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  );

CREATE INDEX IF NOT EXISTS idx_reports_tenant_id ON reports(tenant_id);
ALTER TABLE reports ENABLE ROW LEVEL SECURITY;
ALTER TABLE reports FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON reports;
CREATE POLICY tenant_isolation ON reports
  USING (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  )
  WITH CHECK (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  );

CREATE INDEX IF NOT EXISTS idx_cron_jobs_tenant_id ON cron_jobs(tenant_id);
ALTER TABLE cron_jobs ENABLE ROW LEVEL SECURITY;
ALTER TABLE cron_jobs FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON cron_jobs;
CREATE POLICY tenant_isolation ON cron_jobs
  USING (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  )
  WITH CHECK (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  );

CREATE INDEX IF NOT EXISTS idx_agent_tasks_tenant_id ON agent_tasks(tenant_id);
ALTER TABLE agent_tasks ENABLE ROW LEVEL SECURITY;
ALTER TABLE agent_tasks FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON agent_tasks;
CREATE POLICY tenant_isolation ON agent_tasks
  USING (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  )
  WITH CHECK (
    coalesce(current_setting('app.current_org', true), '*') = '*'
    OR tenant_id = current_setting('app.current_org', true)
  );
`,
};
