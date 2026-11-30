-- DA engine 真 LLM E2E 的 PG 最小六表基线：
-- agent_skills / skill_usage / workflows / workflow_logs / session_memory / reports
-- 来源：DA TS 原版 src/store/pg-migrations 全量基线（43 迁移，pgvector 镜像可载）在
-- scratch PG 上演进出真实终态后 pg_dump --schema-only 六表；RLS/policy 面按 e2e 用途剥除。
-- 用法：psql -f 本文件 建库（宿主启动期另跑的 agent-schema.sql 演进在其上幂等）。
-- 已知边界：不含 pgvector 扩展依赖（六表无向量列）；zhparser 可选回退不适用（无 FTS 对象）；
-- reports/session_memory 指向 sessions 的外键按自包含用途裁剪（E2E 清理按 session_id 直删，不依赖级联）。
-- 第七表 report_references（DaReportRepo.insertInTx 消费）不在本基线：E2E 报告无引用行时无害，带引用的报告写入需另建该表。
CREATE TABLE public.agent_skills (
    id text NOT NULL,
    name text NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    prompt text NOT NULL,
    tools text[] DEFAULT '{*}'::text[] NOT NULL,
    model_role text DEFAULT 'main'::text NOT NULL,
    is_active boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    anti_hallucination_level text,
    test_scenarios jsonb,
    source text DEFAULT 'manual'::text NOT NULL,
    plugin_id text,
    hub_slug text,
    hub_url text,
    triggers text[],
    requires jsonb,
    tags text[],
    install jsonb,
    homepage text,
    version text,
    author text,
    emoji text,
    tenant_id text DEFAULT 'default-user'::text NOT NULL,
    package_dir text,
    package_file_count integer
);

CREATE TABLE public.reports (
    id text NOT NULL,
    session_id text NOT NULL,
    message_id text NOT NULL,
    title text NOT NULL,
    clean_content text NOT NULL,
    raw_content text NOT NULL,
    entities jsonb,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    tenant_id text DEFAULT 'default-user'::text NOT NULL
);

CREATE TABLE public.session_memory (
    id text NOT NULL,
    session_id text NOT NULL,
    content text NOT NULL,
    token_count integer DEFAULT 0,
    last_token_position integer DEFAULT 0,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    search_index_json jsonb
);

CREATE TABLE public.skill_usage (
    skill_id text NOT NULL,
    created_by text DEFAULT 'user'::text,
    use_count integer DEFAULT 0,
    patch_count integer DEFAULT 0,
    last_used_at timestamp with time zone,
    last_patched_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now(),
    state text DEFAULT 'active'::text,
    pinned boolean DEFAULT false
);

CREATE TABLE public.workflow_logs (
    id text NOT NULL,
    workflow_id text NOT NULL,
    agent_id text NOT NULL,
    role text,
    turn integer,
    event_type text NOT NULL,
    tool_name text,
    content jsonb,
    duration_ms integer,
    model_id text,
    tokens_in integer,
    tokens_out integer,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE TABLE public.workflows (
    id text NOT NULL,
    session_id text NOT NULL,
    parent_task_id text,
    team_name text,
    mode text,
    goal text,
    agent_count integer,
    status text DEFAULT 'running'::text NOT NULL,
    started_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    result jsonb,
    error text
);

ALTER TABLE ONLY public.agent_skills
    ADD CONSTRAINT agent_skills_name_source_unique UNIQUE (name, source);

ALTER TABLE ONLY public.agent_skills
    ADD CONSTRAINT agent_skills_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.reports
    ADD CONSTRAINT reports_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.session_memory
    ADD CONSTRAINT session_memory_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.session_memory
    ADD CONSTRAINT session_memory_session_id_key UNIQUE (session_id);

ALTER TABLE ONLY public.skill_usage
    ADD CONSTRAINT skill_usage_pkey PRIMARY KEY (skill_id);

ALTER TABLE ONLY public.workflow_logs
    ADD CONSTRAINT workflow_logs_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.workflows
    ADD CONSTRAINT workflows_pkey PRIMARY KEY (id);

CREATE INDEX idx_agent_skills_active ON public.agent_skills USING btree (is_active) WHERE (is_active = true);

CREATE INDEX idx_agent_skills_plugin_id ON public.agent_skills USING btree (plugin_id) WHERE (plugin_id IS NOT NULL);

CREATE INDEX idx_agent_skills_source ON public.agent_skills USING btree (source);

CREATE INDEX idx_agent_skills_tags ON public.agent_skills USING gin (tags);

CREATE INDEX idx_agent_skills_tenant_id ON public.agent_skills USING btree (tenant_id);

CREATE INDEX idx_agent_skills_triggers ON public.agent_skills USING gin (triggers);

CREATE INDEX idx_reports_message ON public.reports USING btree (message_id);

CREATE INDEX idx_reports_session ON public.reports USING btree (session_id);

CREATE INDEX idx_reports_tenant_id ON public.reports USING btree (tenant_id);

CREATE UNIQUE INDEX idx_session_memory_session ON public.session_memory USING btree (session_id);

CREATE INDEX idx_workflow_logs_agent ON public.workflow_logs USING btree (workflow_id, agent_id);

CREATE INDEX idx_workflow_logs_time ON public.workflow_logs USING btree (created_at);

CREATE INDEX idx_workflow_logs_workflow ON public.workflow_logs USING btree (workflow_id);

CREATE INDEX idx_workflows_parent ON public.workflows USING btree (parent_task_id);

CREATE INDEX idx_workflows_session ON public.workflows USING btree (session_id);

CREATE INDEX idx_workflows_status ON public.workflows USING btree (status);

ALTER TABLE ONLY public.skill_usage
    ADD CONSTRAINT skill_usage_skill_id_fkey FOREIGN KEY (skill_id)
    REFERENCES public.agent_skills(id) ON DELETE CASCADE;
