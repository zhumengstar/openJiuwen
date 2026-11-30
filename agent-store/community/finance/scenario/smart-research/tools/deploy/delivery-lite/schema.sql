-- ============================================================================
-- ⚠️ 本文件是**派生副本**，请勿手工编辑。
--    建表 DDL 的单一事实源 = agents/lead-agent/src/main/resources/schema.sql
--    （lead-agent 启动时经 spring.sql.init 直接执行它，H2 与 MySQL 共用同一份）。
--    改 DDL 请改那份，再重跑同步；两份不一致时以 resources/schema.sql 为准。
-- ⚠️ 方言现状（2026-10-25）：本脚本为 **MySQL 8.0** 语法。
--    目标数据库已确认为 **GaussDB**，但**具体形态待确认**（openGauss 内核 / GaussDB(for MySQL) /
--    sql_compatibility 取值）⇒ 形态确认后本脚本需出对应版本。见《GaussDB 对接确认清单》。
-- 本文件比源头多三段 MySQL 专用内容：
--    ① 建库/选库（CREATE DATABASE / USE）—— 供容器 initdb 与 DBA 手工建库
--    ② 存量库幂等迁移（information_schema 判存 + PREPARE 动态 DDL）
--    ③ event_log 建表（该表由 EventLogRecorder 自建，不在 JPA 实体范围内）
-- ============================================================================

-- ============================================================================
-- fin-agent-framework 数据库初始化脚本（MySQL 8.0，mb4）
-- 库：fin_framework
-- ============================================================================

CREATE DATABASE IF NOT EXISTS fin_framework DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE fin_framework;

-- ========== 模型配置（C14 LLM 网关，批次1）==========
CREATE TABLE IF NOT EXISTS model_config (
  id                VARCHAR(64) PRIMARY KEY,
  name              VARCHAR(128) NOT NULL,
  provider          VARCHAR(64) NOT NULL,
  model             VARCHAR(128) NOT NULL,
  api_base          VARCHAR(512) NOT NULL,
  api_key_encrypted TEXT,
  category          VARCHAR(32) NOT NULL DEFAULT 'llm',
  roles             TEXT,
  is_default        TINYINT NOT NULL DEFAULT 0,
  status            VARCHAR(16) NOT NULL DEFAULT 'active',
  user_id           VARCHAR(64),
  user_selectable   TINYINT NOT NULL DEFAULT 0,
  params            TEXT,
  created_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX model_config_idx_category (category),
  INDEX model_config_idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== Agent 注册持久化（设计§5.1，AgentRegistrationEntity 规范）==========
CREATE TABLE IF NOT EXISTS agents (
  agent_id        VARCHAR(128) NOT NULL,
  display_name    VARCHAR(256) NOT NULL,
  role            VARCHAR(64),
  version         VARCHAR(32) NOT NULL,
  endpoint        VARCHAR(512) NOT NULL,
  status          VARCHAR(16) NOT NULL DEFAULT 'online',
  traffic_weight  INT NOT NULL DEFAULT 100,
  canary_tag      VARCHAR(64),
  load_ratio      DOUBLE NOT NULL DEFAULT 0.0,
  avg_latency_ms  BIGINT NOT NULL DEFAULT 0,
  total_calls     BIGINT NOT NULL DEFAULT 0,
  success_calls   BIGINT NOT NULL DEFAULT 0,
  tenant_id       VARCHAR(64) DEFAULT 'default',
  intents         TEXT,
  tags            TEXT,
  capabilities    TEXT,
  data_sources    TEXT,
  description     VARCHAR(512),
  agent_secret    VARCHAR(128),
  created_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agent_id, endpoint),
  INDEX agents_idx_status (status),
  INDEX agents_idx_role (role)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== Agent 能力子表（历史遗留：当前无 Entity 映射、空表，保留以对齐存量库）==========
CREATE TABLE IF NOT EXISTS agent_capabilities (
  id               BIGINT AUTO_INCREMENT PRIMARY KEY,
  agent_id         VARCHAR(128) NOT NULL,
  capability_type  VARCHAR(32) NOT NULL,
  capability_value VARCHAR(128) NOT NULL,
  INDEX agent_capabilities_idx_agent (agent_id),
  INDEX agent_capabilities_idx_type_value (capability_type, capability_value)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS agent_tools (
  id        BIGINT AUTO_INCREMENT PRIMARY KEY,
  agent_id  VARCHAR(128) NOT NULL,
  tool_name VARCHAR(128) NOT NULL,
  required  TINYINT NOT NULL DEFAULT 1,
  INDEX agent_tools_idx_agent (agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS agent_skills (
  id       BIGINT AUTO_INCREMENT PRIMARY KEY,
  agent_id VARCHAR(128) NOT NULL,
  skill_id VARCHAR(128) NOT NULL,
  INDEX agent_skills_idx_agent (agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 智能体定义（AgentDefinitionEntity，管理面 build 产物 agent-def.json）==========
CREATE TABLE IF NOT EXISTS agent_definitions (
  id              VARCHAR(64) PRIMARY KEY,
  agent_id        VARCHAR(128) NOT NULL,
  agent_name      VARCHAR(256),
  report_type     VARCHAR(64),
  definition_json LONGTEXT NOT NULL,
  status          VARCHAR(32) DEFAULT 'draft',
  version         INT DEFAULT 1,
  created_by      VARCHAR(64),
  created_at      DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at      DATETIME DEFAULT CURRENT_TIMESTAMP,
  INDEX agent_definitions_idx_agent_id (agent_id),
  INDEX agent_definitions_idx_status (status),
  INDEX agent_definitions_idx_report_type (report_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 智能体模板（AgentTemplateEntity，agent-def.json 快照；agent_id 唯一）==========
CREATE TABLE IF NOT EXISTS agent_templates (
  id                   VARCHAR(64) PRIMARY KEY,
  agent_id             VARCHAR(128) NOT NULL,
  template_name        VARCHAR(256),
  definition_json      LONGTEXT NOT NULL,
  source_definition_id VARCHAR(64),
  version              INT DEFAULT 1,
  created_by           VARCHAR(64),
  created_at           DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at           DATETIME DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 章写作耗时（ChapterDurationEntity，§10.5 ETA 中位数数据源）==========
CREATE TABLE IF NOT EXISTS chapter_duration (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  agent_id    VARCHAR(128),
  skill       VARCHAR(128),
  chapter_num INT NOT NULL DEFAULT 0,
  duration_ms BIGINT NOT NULL,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX chapter_duration_idx_skill (skill),
  INDEX chapter_duration_idx_agent_id (agent_id),
  INDEX chapter_duration_idx_created_at (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 模型路由配置（ModelRouteConfigEntity，MR-1 统一模型配置）==========
-- ⚠️ 本表**只有 updated_at 没有 created_at**（原实体只标了 @UpdateTimestamp）。
CREATE TABLE IF NOT EXISTS model_route_config (
  route_key       VARCHAR(32) PRIMARY KEY,
  agent_id        VARCHAR(128) DEFAULT '',
  model_config_id VARCHAR(64) NOT NULL,
  updated_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 报告大纲实例（OutlineInstanceEntity，P-1 结构确认关卡）==========
CREATE TABLE IF NOT EXISTS outline_instance (
  id                     VARCHAR(64) PRIMARY KEY,
  session_id             VARCHAR(128) NOT NULL,
  agent_id               VARCHAR(128) NOT NULL,
  l2_outline_json        LONGTEXT,
  l3_frozen_json         LONGTEXT,
  status                 VARCHAR(32) NOT NULL DEFAULT 'draft',
  version                INT DEFAULT 1,
  confirmed_at           DATETIME,
  confirmed_by           VARCHAR(64),
  conflicts_json         LONGTEXT,
  research_overview_json LONGTEXT,
  created_at             DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at             DATETIME DEFAULT CURRENT_TIMESTAMP,
  INDEX outline_instance_idx_session_id (session_id),
  INDEX outline_instance_idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 报告写作全链路统计（ReportWritingStatsEntity，2026-09-11 方案）==========
CREATE TABLE IF NOT EXISTS report_writing_stats (
  id                BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id        VARCHAR(96) NOT NULL,
  chapter_num       INT NOT NULL DEFAULT 0,
  chapter_name      VARCHAR(128),
  model             VARCHAR(96),
  prompt_tokens     BIGINT NOT NULL DEFAULT 0,
  completion_tokens BIGINT NOT NULL DEFAULT 0,
  reasoning_tokens  BIGINT NOT NULL DEFAULT 0,
  total_tokens      BIGINT NOT NULL DEFAULT 0,
  model_calls       INT NOT NULL DEFAULT 0,
  model_duration_ms BIGINT NOT NULL DEFAULT 0,
  tool_calls        INT NOT NULL DEFAULT 0,
  tool_duration_ms  BIGINT NOT NULL DEFAULT 0,
  total_duration_ms BIGINT NOT NULL DEFAULT 0,
  created_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX report_writing_stats_idx_rws_session (session_id),
  INDEX report_writing_stats_idx_rws_session_chapter (session_id, chapter_num)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 平台级键值设置（SystemSettingEntity）==========
-- ⚠️ 列名 value 在 H2 2.x 是保留字（MySQL 不是）⇒ 用反引号引用（MySQL 原生、H2 的 MySQL 模式同样认）。
CREATE TABLE IF NOT EXISTS system_setting (
  id            VARCHAR(128) PRIMARY KEY,
  `value`       TEXT,
  created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== Token 用量（TokenUsageEntity，每次 LLM 调用一条）==========
CREATE TABLE IF NOT EXISTS token_usage (
  id                BIGINT AUTO_INCREMENT PRIMARY KEY,
  agent_id          VARCHAR(128),
  session_id        VARCHAR(96),
  role              VARCHAR(64),
  model             VARCHAR(128),
  route_key         VARCHAR(64),
  provider          VARCHAR(64),
  prompt_tokens     INT NOT NULL DEFAULT 0,
  completion_tokens INT NOT NULL DEFAULT 0,
  reasoning_tokens  INT NOT NULL DEFAULT 0,
  total_tokens      INT NOT NULL DEFAULT 0,
  status            VARCHAR(16) NOT NULL DEFAULT 'success',
  error_type        VARCHAR(32),
  error_message     VARCHAR(500),
  created_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX token_usage_idx_created_at (created_at),
  INDEX token_usage_idx_model (model),
  INDEX token_usage_idx_agent_id (agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== Tool 表（ToolEntity，给人下载的独立资源；不绑 Agent、无发布流程）==========
CREATE TABLE IF NOT EXISTS tool (
  name        VARCHAR(128) PRIMARY KEY,
  description VARCHAR(512),
  file_path   VARCHAR(512),
  file_size   BIGINT,
  file_type   VARCHAR(255),
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== MCP 服务表（批次B）==========
CREATE TABLE IF NOT EXISTS mcp_service (
  name        VARCHAR(128) PRIMARY KEY,
  transport   VARCHAR(32) NOT NULL DEFAULT 'sse',
  url         VARCHAR(512),
  command     VARCHAR(256),
  args        TEXT,
  cwd         VARCHAR(256),
  env         TEXT,
  headers     TEXT,
  timeout_s   INT,
  roles       TEXT,
  shared      TINYINT NOT NULL DEFAULT 1,
  enabled     TINYINT NOT NULL DEFAULT 1,
  description VARCHAR(256),
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== Skill 表（批次C，绑 Agent 不绑角色）==========
CREATE TABLE IF NOT EXISTS skill (
  name          VARCHAR(128) PRIMARY KEY,
  description   VARCHAR(512) NOT NULL,
  skill_name_cn VARCHAR(128),
  agent_ids     TEXT,
  file_path     VARCHAR(512),
  file_size     BIGINT,
  status        VARCHAR(16) NOT NULL DEFAULT 'draft',
  created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 角色表（角色=岗位，系统设置内管理）==========
CREATE TABLE IF NOT EXISTS role (
  id          VARCHAR(64) PRIMARY KEY,
  name        VARCHAR(128) NOT NULL,
  icon        VARCHAR(64),
  description VARCHAR(256),
  agent_ids   TEXT,
  is_system   TINYINT NOT NULL DEFAULT 0,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX role_idx_is_system (is_system)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 用户表（C11 预留，当前单租户；user 是 MySQL 保留字，表名用 sys_user）==========
CREATE TABLE IF NOT EXISTS sys_user (
  id            VARCHAR(64) PRIMARY KEY,
  username      VARCHAR(128) NOT NULL,
  role_ids      TEXT,
  status        VARCHAR(16) NOT NULL DEFAULT 'active',
  password_hash VARCHAR(100),
  created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX sys_user_idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 知识库表（接入成熟 RAG，绑岗位同 mcp_service.roles）==========
CREATE TABLE IF NOT EXISTS knowledge_base (
  id                VARCHAR(64) PRIMARY KEY,
  name              VARCHAR(128) NOT NULL,
  store_type        VARCHAR(32) NOT NULL DEFAULT 'in_memory',
  doc_count         INT NOT NULL DEFAULT 0,
  roles             TEXT,
  rag_type          VARCHAR(32) DEFAULT 'none',
  rag_api_base      VARCHAR(512),
  rag_api_key       TEXT,
  rag_connection_id VARCHAR(64),
  external_kb_id    VARCHAR(128),
  status            VARCHAR(16) NOT NULL DEFAULT 'active',
  description       VARCHAR(256),
  created_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX knowledge_base_idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== RAG 接入配置表（独立实体，可复用：provider+apiBase+apiKey+测试）==========
CREATE TABLE IF NOT EXISTS rag_connection (
  id          VARCHAR(64) PRIMARY KEY,
  name        VARCHAR(128) NOT NULL,
  provider    VARCHAR(32) NOT NULL,
  api_base    VARCHAR(512),
  api_key     TEXT,
  status      VARCHAR(16) NOT NULL DEFAULT 'active',
  description VARCHAR(256),
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX rag_connection_idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 对话会话表（用户侧前端，对应原型 shared.js 的 thread）==========
CREATE TABLE IF NOT EXISTS conversation (
  id              VARCHAR(128) PRIMARY KEY,
  user_id         VARCHAR(128),
  role            VARCHAR(64),
  agent_type      VARCHAR(64),
  agent_name      VARCHAR(128),
  model_config_id VARCHAR(64),
  params          TEXT,
  selected_kb     VARCHAR(1024),
  ticket_no       VARCHAR(64),
  title           VARCHAR(256),
  report_subject  VARCHAR(512),
  pinned          TINYINT NOT NULL DEFAULT 0,
  deleted         TINYINT NOT NULL DEFAULT 0,
  messages        LONGTEXT,
  created_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX conversation_idx_user (user_id),
  INDEX conversation_idx_deleted (deleted),
  INDEX conversation_idx_agent_type (agent_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 用户知识库表（每个用户 KB = 一个外部 RAG dataset）==========
CREATE TABLE IF NOT EXISTS user_knowledge_base (
  id                VARCHAR(64) PRIMARY KEY,
  user_id           VARCHAR(128) NOT NULL,
  name              VARCHAR(128) NOT NULL,
  external_kb_id    VARCHAR(128),
  rag_connection_id VARCHAR(64),
  doc_count         INT NOT NULL DEFAULT 0,
  status            VARCHAR(16) NOT NULL DEFAULT 'active',
  description       VARCHAR(256),
  created_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at        DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX user_knowledge_base_idx_user (user_id),
  INDEX user_knowledge_base_idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ========== 兼容已建表的 ALTER（补列，幂等）==========
-- 注意：MySQL 8.0 不支持 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS`（仅 MariaDB 支持），
--       直接使用会导致 init 脚本语法报错并中断后续建表。改用 information_schema 判存 + 动态 DDL，
--       对「全新建库」与「升级旧库」均幂等安全。
-- agents 表补 JSON 列（批次A 简化方案：能力落主表 TEXT）
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND COLUMN_NAME='tenant_id')=0, "ALTER TABLE agents ADD COLUMN tenant_id VARCHAR(64) DEFAULT 'default'", 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND COLUMN_NAME='intents')=0, 'ALTER TABLE agents ADD COLUMN intents TEXT', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND COLUMN_NAME='tags')=0, 'ALTER TABLE agents ADD COLUMN tags TEXT', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND COLUMN_NAME='capabilities')=0, 'ALTER TABLE agents ADD COLUMN capabilities TEXT', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND COLUMN_NAME='data_sources')=0, 'ALTER TABLE agents ADD COLUMN data_sources TEXT', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND COLUMN_NAME='description')=0, 'ALTER TABLE agents ADD COLUMN description VARCHAR(512)', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;
-- per-agent 凭证（登录改造 + per-agent secret 签发）
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND COLUMN_NAME='agent_secret')=0, 'ALTER TABLE agents ADD COLUMN agent_secret VARCHAR(128)', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;

-- ========== 多副本：agents 主键改联合（agent_id+endpoint），幂等迁移 ==========
-- 前置：三子表(agent_capabilities/agent_tools/agent_skills)旧外键引用 agents(agent_id) 单列，
--       主键变联合后单列不再唯一、外键失效，需先删外键。查实际外键名：
--   SELECT TABLE_NAME, CONSTRAINT_NAME FROM information_schema.KEY_COLUMN_USAGE
--   WHERE TABLE_SCHEMA=DATABASE() AND COLUMN_NAME='agent_id' AND REFERENCED_TABLE_NAME='agents';
-- 用查到的名字：ALTER TABLE <表名> DROP FOREIGN KEY <约束名>;（无外键则跳过）
-- 1) endpoint 先置 NOT NULL（主键列要求；已是 NOT NULL 则 MODIFY 无副作用）
ALTER TABLE agents MODIFY COLUMN endpoint VARCHAR(512) NOT NULL;
-- 2) 改主键（联合 agent_id+endpoint，支持同 agentId 多副本/多实例）；仅当当前主键不是该组合时才执行
SET @pk := (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY ORDINAL_POSITION) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agents' AND CONSTRAINT_NAME='PRIMARY');
SET @ddl := IF(@pk IS NULL OR @pk <> 'agent_id,endpoint', 'ALTER TABLE agents DROP PRIMARY KEY, ADD PRIMARY KEY (agent_id, endpoint)', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;

-- knowledge_base 加 rag_connection_id 列（旧列 rag_type/rag_api_base/rag_api_key 保留 dormant，Entity 不再映射）
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='knowledge_base' AND COLUMN_NAME='rag_connection_id')=0, 'ALTER TABLE knowledge_base ADD COLUMN rag_connection_id VARCHAR(64)', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;

-- sys_user 补列（兼容已建表）：role_ids（多岗位 TEXT JSON）+ password_hash（BCrypt，统一登录）
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='sys_user' AND COLUMN_NAME='role_ids')=0, 'ALTER TABLE sys_user ADD COLUMN role_ids TEXT', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;
SET @ddl := IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='sys_user' AND COLUMN_NAME='password_hash')=0, 'ALTER TABLE sys_user ADD COLUMN password_hash VARCHAR(100)', 'DO 0');
PREPARE st FROM @ddl; EXECUTE st; DEALLOCATE PREPARE st;

-- ========== 统一事件日志表（质检/可解释性/仲裁/评分共用账本）==========
-- 与 EventLogRecorder.DDL 保持一致；读写热路径不再执行 DDL，建表统一由本脚本负责，
-- 否则容器的 event_log 表不存在 → 质检页签/可解释性面板无数据。
CREATE TABLE IF NOT EXISTS event_log (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id     VARCHAR(96) NOT NULL COMMENT 'lead conversationId=前端 thread.id',
  event_type     VARCHAR(48) NOT NULL COMMENT 'QA_CHAPTER_GATE/QA_REPORT_GATE/QA_RULE_OUTCOME/ARBITRATION_CONFLICT/THOUGHT_STAGE',
  correlation_id VARCHAR(64) NULL COMMENT '业务关联（章ID/冲突docId/评分runId;可空）',
  run_id         VARCHAR(64) NULL COMMENT '批次/运行标识：一次手动质检=同一runId；读回透出→前端按此精确分质检批次(不再依赖时间簇)',
  basis          VARCHAR(240) NOT NULL COMMENT 'decision_basis ≤240字',
  reason_code    VARCHAR(48) NULL COMMENT '失败原因/策略标记',
  evidence       MEDIUMTEXT NULL COMMENT '可审计证据',
  artifact       MEDIUMTEXT NULL COMMENT '结构化产物 JSON(可超64KB,故不用TEXT)',
  status         VARCHAR(16) NULL COMMENT '结论状态(passed/review/applied/skipped/warning;词表EventVocab)',
  qa_gate        VARCHAR(16) NULL COMMENT 'gate 类型/来源(rule/report_gate/override;词表EventVocab;与 rating_event.qa_gate 结果语义不同)',
  level          VARCHAR(16) NULL COMMENT 'audit/display',
  event_key      VARCHAR(128) NOT NULL COMMENT '{event_type}:{correlation_id}:{sha1(runId|basis|evidence|artifact)}',
  created_at     DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_session_event (session_id, event_key),
  KEY idx_session (session_id),
  KEY idx_session_type (session_id, event_type),
  KEY idx_session_run (session_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统一事件日志(可解释性/质检/仲裁/评分共用账本;decision_basis 契约)';
