-- GaussDB 基线 schema（版本 1，PostgreSQL 兼容模式）
-- 模板变量：${prefix} 表前缀、${ttl_days} 保留天数（由清理任务按天删除）
-- 与 PG 的差异：按分布键做 HASH 分布；分布键必须包含在主键内

CREATE TABLE IF NOT EXISTS ${prefix}traces
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    workspace_id VARCHAR(64) NOT NULL DEFAULT 'default',
    agent_id VARCHAR(128) NOT NULL DEFAULT '',
    agent_version VARCHAR(64) NOT NULL DEFAULT '',
    session_id VARCHAR(128),
    user_ref VARCHAR(128),
    status VARCHAR(16) NOT NULL DEFAULT 'ok',
    start_time TIMESTAMPTZ NOT NULL,
    end_time TIMESTAMPTZ,
    duration_ms DOUBLE PRECISION NOT NULL DEFAULT 0,
    span_count INTEGER NOT NULL DEFAULT 0,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    cost DOUBLE PRECISION NOT NULL DEFAULT 0,
    input_ref VARCHAR(512),
    output_ref VARCHAR(512),
    pipeline_version VARCHAR(64) NOT NULL DEFAULT '',
    tags JSONB NOT NULL,
    attributes JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
)
DISTRIBUTE BY HASH (trace_id);

CREATE INDEX IF NOT EXISTS ${prefix}traces_start_idx
    ON ${prefix}traces (project_id, start_time);

CREATE TABLE IF NOT EXISTS ${prefix}spans
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    span_id VARCHAR(64) NOT NULL,
    workspace_id VARCHAR(64) NOT NULL DEFAULT 'default',
    parent_span_id VARCHAR(64),
    name VARCHAR(256) NOT NULL,
    kind VARCHAR(16) NOT NULL DEFAULT 'other',
    status VARCHAR(16) NOT NULL DEFAULT 'ok',
    model VARCHAR(128) NOT NULL DEFAULT '',
    start_time TIMESTAMPTZ NOT NULL,
    end_time TIMESTAMPTZ,
    duration_ms DOUBLE PRECISION NOT NULL DEFAULT 0,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    cost DOUBLE PRECISION NOT NULL DEFAULT 0,
    attributes JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
)
DISTRIBUTE BY HASH (trace_id);

CREATE INDEX IF NOT EXISTS ${prefix}spans_start_idx
    ON ${prefix}spans (project_id, start_time);
CREATE INDEX IF NOT EXISTS ${prefix}spans_trace_idx
    ON ${prefix}spans (project_id, trace_id);

CREATE TABLE IF NOT EXISTS ${prefix}events
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    span_id VARCHAR(64),
    name VARCHAR(256) NOT NULL,
    level VARCHAR(16) NOT NULL DEFAULT 'info',
    payload JSONB NOT NULL,
    timestamp TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
)
DISTRIBUTE BY HASH (trace_id);

CREATE INDEX IF NOT EXISTS ${prefix}events_trace_idx
    ON ${prefix}events (project_id, trace_id, timestamp);

CREATE TABLE IF NOT EXISTS ${prefix}metric_points
(
    project_id VARCHAR(64) NOT NULL,
    metric VARCHAR(128) NOT NULL,
    granularity VARCHAR(16) NOT NULL,
    window_start TIMESTAMPTZ NOT NULL,
    window_end TIMESTAMPTZ NOT NULL,
    dims JSONB NOT NULL,
    value DOUBLE PRECISION NOT NULL,
    unit VARCHAR(32) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, metric, granularity, window_start)
)
DISTRIBUTE BY HASH (metric);

CREATE INDEX IF NOT EXISTS ${prefix}metric_window_idx
    ON ${prefix}metric_points (project_id, window_start);

CREATE TABLE IF NOT EXISTS ${prefix}eval_samples
(
    project_id VARCHAR(64) NOT NULL,
    dataset_id VARCHAR(64) NOT NULL,
    sample_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64),
    input_ref VARCHAR(512) NOT NULL DEFAULT '',
    expected_ref VARCHAR(512) NOT NULL DEFAULT '',
    metadata JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, dataset_id, sample_id)
)
DISTRIBUTE BY HASH (dataset_id);

CREATE INDEX IF NOT EXISTS ${prefix}samples_trace_idx
    ON ${prefix}eval_samples (project_id, trace_id);

CREATE TABLE IF NOT EXISTS ${prefix}scores
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    score_id VARCHAR(64) NOT NULL,
    span_id VARCHAR(64),
    eval_run_id VARCHAR(64) NOT NULL DEFAULT '',
    evaluator VARCHAR(128) NOT NULL,
    score DOUBLE PRECISION NOT NULL,
    label VARCHAR(128) NOT NULL DEFAULT '',
    rationale TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, trace_id, score_id)
)
DISTRIBUTE BY HASH (trace_id);

CREATE INDEX IF NOT EXISTS ${prefix}scores_run_idx
    ON ${prefix}scores (project_id, eval_run_id);
