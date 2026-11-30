-- ============================================================================
-- fin-agent-framework 建表脚本（权威版本）
-- ============================================================================
-- 定位：本文件是**建表 DDL 的单一事实源**。lead-agent 启动时经 spring.sql.init 执行
--       （application.yml: spring.sql.init.mode=always, schema-locations=classpath:schema.sql），
--       tools/deploy/*.sql 是它的派生副本（供 MySQL 容器 initdb / DBA 审阅）。
--
-- 为什么由应用跑 DDL：本版按指定版本适配要求摘除了 spring-boot-starter-data-jpa
-- （见《data-jpa 改造专项方案》），原 `spring.jpa.hibernate.ddl-auto: update` 的自动建表随之失效。
-- 改用本脚本 + `CREATE TABLE IF NOT EXISTS`（幂等）承担，H2 与 MySQL 共用同一份 DDL。
--
-- ⚠️ 方言现状（2026-10-25）：本脚本为 **MySQL 8.0** 语法。目标数据库已确认为 **GaussDB**，
--    但**具体形态待确认**（openGauss 内核 / GaussDB(for MySQL) / sql_compatibility 取值）
--    ⇒ 形态确认后本脚本需出对应版本（涉及 `AUTO_INCREMENT`、`ON UPDATE CURRENT_TIMESTAMP`、
--    `TINYINT`、`bit(1)`、反引号标识符等）。见《GaussDB 对接确认清单》。
--
-- ⚠️ 本次补齐的历史缺口（原 DDL 一直不完整，靠 ddl-auto 静默补列 —— 摘掉 JPA 后会直接暴露）：
--   ① 缺 9 张表的建表语句：agent_definitions / agent_templates / chapter_duration /
--      model_route_config / outline_instance / report_writing_stats / system_setting /
--      token_usage / tool
--   ② model_config 缺 user_id / user_selectable 两列（无任何迁移器兜底）
--   ③ skill 缺 skill_name_cn 列（无任何迁移器兜底）
--   ④ conversation 缺 ticket_no 列（无任何迁移器兜底）；
--      params / selected_kb / report_subject 三列由 ConversationSchemaMigrator 兜底，
--      但此处也一并写入，使本文件自足。
--
-- 方言：以下写法在 H2 2.4（MODE=MySQL）与 MySQL 8.0 上**双端实测可执行**：
--       AUTO_INCREMENT / LONGTEXT / MEDIUMTEXT / TINYINT / DOUBLE / DATETIME /
--       DEFAULT CURRENT_TIMESTAMP / ON UPDATE CURRENT_TIMESTAMP / INDEX x (col) /
--       ENGINE=InnoDB DEFAULT CHARSET=utf8mb4。
--       ⚠️ 本文件**不含** CREATE DATABASE / USE / ALTER 迁移语句（那些是 MySQL 专用，
--          H2 会报错）；MySQL 侧的库名与存量迁移由 tools/deploy/*.sql 承担。
--
-- 不在本文件范围的表（由各自的记录器在运行时自建，行为与改造前一致）：
--   runtime_citation（RuntimeCitationRecorder）/ event_log（EventLogRecorder）/
--   llm_judgement（LlmsJudgeStore）/ quality_findings（QualityFindingsStore）/
--   rating_event（RatingEventRecorder）
-- ============================================================================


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
