-- ClickHouse 基线 schema（版本 1）
-- 模板变量：${prefix} 表前缀、${ttl_days} 明细保留天数
-- 约定：project_id 作为排序键首列，查询层强制按项目过滤

CREATE TABLE IF NOT EXISTS ${prefix}traces
(
    trace_id String,
    project_id String,
    workspace_id String DEFAULT 'default',
    agent_id String DEFAULT '',
    agent_version String DEFAULT '',
    session_id Nullable(String),
    user_ref Nullable(String),
    status LowCardinality(String) DEFAULT 'ok',
    start_time DateTime64(3, 'UTC'),
    end_time Nullable(DateTime64(3, 'UTC')),
    duration_ms Float64 DEFAULT 0,
    span_count UInt32 DEFAULT 0,
    input_tokens UInt32 DEFAULT 0,
    output_tokens UInt32 DEFAULT 0,
    cost Float64 DEFAULT 0,
    input_ref Nullable(String),
    output_ref Nullable(String),
    pipeline_version String DEFAULT '',
    tags String DEFAULT '{}',
    attributes String DEFAULT '{}',
    created_at DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = ReplacingMergeTree(created_at)
PARTITION BY toYYYYMMDD(start_time)
ORDER BY (project_id, trace_id)
TTL start_time + INTERVAL ${ttl_days} DAY;

CREATE TABLE IF NOT EXISTS ${prefix}spans
(
    trace_id String,
    span_id String,
    project_id String,
    workspace_id String DEFAULT 'default',
    parent_span_id Nullable(String),
    name String,
    kind LowCardinality(String) DEFAULT 'other',
    status LowCardinality(String) DEFAULT 'ok',
    model String DEFAULT '',
    start_time DateTime64(3, 'UTC'),
    end_time Nullable(DateTime64(3, 'UTC')),
    duration_ms Float64 DEFAULT 0,
    input_tokens UInt32 DEFAULT 0,
    output_tokens UInt32 DEFAULT 0,
    cost Float64 DEFAULT 0,
    attributes String DEFAULT '{}',
    created_at DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = ReplacingMergeTree(created_at)
PARTITION BY toYYYYMMDD(start_time)
ORDER BY (project_id, trace_id, span_id)
TTL start_time + INTERVAL ${ttl_days} DAY;

CREATE TABLE IF NOT EXISTS ${prefix}events
(
    project_id String,
    trace_id String,
    span_id Nullable(String),
    name String,
    level LowCardinality(String) DEFAULT 'info',
    payload String DEFAULT '{}',
    timestamp DateTime64(3, 'UTC'),
    created_at DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(timestamp)
ORDER BY (project_id, trace_id, timestamp)
TTL timestamp + INTERVAL ${ttl_days} DAY;

CREATE TABLE IF NOT EXISTS ${prefix}metric_points
(
    project_id String,
    metric String,
    granularity LowCardinality(String),
    window_start DateTime64(3, 'UTC'),
    window_end DateTime64(3, 'UTC'),
    dims String DEFAULT '{}',
    value Float64,
    unit String DEFAULT '',
    created_at DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = ReplacingMergeTree(created_at)
PARTITION BY toYYYYMM(window_start)
ORDER BY (project_id, metric, granularity, window_start, dims);

CREATE TABLE IF NOT EXISTS ${prefix}eval_samples
(
    sample_id String,
    project_id String,
    dataset_id String,
    trace_id Nullable(String),
    input_ref String DEFAULT '',
    expected_ref String DEFAULT '',
    metadata String DEFAULT '{}',
    created_at DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = ReplacingMergeTree(created_at)
ORDER BY (project_id, dataset_id, sample_id);

CREATE TABLE IF NOT EXISTS ${prefix}scores
(
    score_id String,
    project_id String,
    trace_id String,
    span_id Nullable(String),
    eval_run_id String DEFAULT '',
    evaluator String,
    score Float64,
    label String DEFAULT '',
    rationale String DEFAULT '',
    created_at DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = ReplacingMergeTree(created_at)
PARTITION BY toYYYYMM(created_at)
ORDER BY (project_id, trace_id, score_id)
TTL created_at + INTERVAL ${ttl_days} DAY;
