-- =============================================================================
-- FEAT-069 三账号 GRANT 脚本模板（与需求文档 §3.1 矩阵 33 行一一对应）
-- 账号名占位符由部署面替换：<da_account> DA 后端 / <agent_account> agent / <ke_account> 知识工程组
--
-- 执行前置（部署面，先于本脚本与宿主首次启动完成）：
--   1) agent 属主表 ownership 移交（现状 owner 为 DA 账号角色，DDL 要求 owner 权限）：
--      ALTER TABLE session_memory OWNER TO <agent_account>;
--      ALTER TABLE workflows OWNER TO <agent_account>;
--      ALTER TABLE workflow_logs OWNER TO <agent_account>;
--      ALTER TABLE reports OWNER TO <agent_account>;
--      ALTER TABLE report_references OWNER TO <agent_account>;
--      ALTER TABLE agent_todos OWNER TO <agent_account>;
--      ALTER TABLE agent_skills OWNER TO <agent_account>;
--      ALTER TABLE skill_usage OWNER TO <agent_account>;
--      ALTER TABLE skill_versions OWNER TO <agent_account>;
--      ALTER TABLE agent_memory OWNER TO <agent_account>;
--      ALTER TABLE agent_teams OWNER TO <agent_account>;
--      ALTER TABLE agent_team_members OWNER TO <agent_account>;
--      （或对 <agent_account> GRANT owner 角色继承；是否执行按现状 owner 判定）
--   2) schema 级 CREATE 授权（agent_todos 建表前提）：GRANT CREATE ON SCHEMA <schema> TO <agent_account>;
--   移交后 DA 侧不再对这些表执行迁移演进（属主＝schema 与演进的负责团队，需求文档 §3.1）。
--
-- 变更纪律：先改需求文档矩阵，再改本脚本（需求文档 §3.8）。
-- =============================================================================

-- -----------------------------------------------------------------------------
-- agent 账号：agent 属主表（读写）
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE, DELETE ON session_memory TO <agent_account>;
GRANT SELECT, INSERT, UPDATE, DELETE ON workflows, workflow_logs TO <agent_account>;
GRANT SELECT, INSERT, UPDATE, DELETE ON reports, report_references TO <agent_account>;
GRANT SELECT, INSERT, UPDATE, DELETE ON agent_todos TO <agent_account>;            -- D1 生效条件
GRANT SELECT, INSERT, UPDATE, DELETE ON agent_skills, skill_usage, skill_versions,
      agent_memory TO <agent_account>;

-- agent 账号：执行装配只读
GRANT SELECT ON agent_teams, agent_team_members TO <agent_account>;

-- agent 账号：一期 KB 直读例外（目标态随知识工程组捆绑检索服务交付后收回，需求文档 §3.5）
GRANT SELECT ON wiki_pages, wiki_links TO <agent_account>;

-- agent 账号：知识库域目标态（知识管线交付后启用，一期保持注释态）
-- GRANT SELECT, INSERT, UPDATE, DELETE ON knowledge_bases, documents, wiki_pages,
--       wiki_links, embeddings, anchors, tags, document_tags, search_cache TO <agent_account>;

-- -----------------------------------------------------------------------------
-- DA 后端账号：agent 属主表
-- -----------------------------------------------------------------------------
-- 读+删粒度（"DA 只删不写内容"由 GRANT 强制——会话删除级联与展示）
GRANT SELECT, DELETE ON workflows, workflow_logs TO <da_account>;
GRANT SELECT, DELETE ON reports, report_references TO <da_account>;
GRANT SELECT, DELETE ON agent_todos TO <da_account>;                               -- D1 生效条件
-- 读写（展示＋运维纠错直改＋管理界面写路径）
GRANT SELECT, INSERT, UPDATE, DELETE ON session_memory TO <da_account>;
GRANT SELECT, INSERT, UPDATE, DELETE ON agent_skills TO <da_account>;
GRANT SELECT, INSERT, UPDATE, DELETE ON agent_teams, agent_team_members TO <da_account>;
-- 只读（可观测兜底）
GRANT SELECT ON skill_usage, skill_versions, agent_memory TO <da_account>;

-- -----------------------------------------------------------------------------
-- 知识工程组账号（知识库域目标态属主；一期不授权，目标态启用）
-- -----------------------------------------------------------------------------
-- GRANT SELECT, INSERT, UPDATE, DELETE ON knowledge_bases, documents, wiki_pages,
--       wiki_links, embeddings, anchors, tags, document_tags, search_cache TO <ke_account>;

-- -----------------------------------------------------------------------------
-- 作战部属主表（sessions/messages/agent_tasks/plugins/skills/users/audit_log/
-- settings/cron_jobs/module_states/config_versions/extension_requests 及知识库域一期）
-- 对 agent 账号：不授权——默认无权限即数据库层强制（需求文档 §3.1 推论与验收第 1/6 项）
-- -----------------------------------------------------------------------------
