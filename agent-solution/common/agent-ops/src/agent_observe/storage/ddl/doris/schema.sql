-- Doris 基线 schema（版本 1）
-- 模板变量：${prefix} 表前缀、${ttl_days} 明细保留天数（Doris 依赖动态分区做 TTL）
-- 约定：project_id 作为 key 首列，查询层强制按项目过滤

CREATE TABLE IF NOT EXISTS ${prefix}traces
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    start_time DATETIME(3) NOT NULL,
    workspace_id VARCHAR(64) NOT NULL DEFAULT 'default',
    agent_id VARCHAR(128) NOT NULL DEFAULT '',
    agent_version VARCHAR(64) NOT NULL DEFAULT '',
    session_id VARCHAR(128) NULL,
    user_ref VARCHAR(128) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ok',
    end_time DATETIME(3) NULL,
    duration_ms DOUBLE NOT NULL DEFAULT '0',
    span_count INT NOT NULL DEFAULT '0',
    input_tokens BIGINT NOT NULL DEFAULT '0',
    output_tokens BIGINT NOT NULL DEFAULT '0',
    cost DOUBLE NOT NULL DEFAULT '0',
    input_ref VARCHAR(512) NULL,
    output_ref VARCHAR(512) NULL,
    pipeline_version VARCHAR(64) NOT NULL DEFAULT '',
    tags VARCHAR(4096) NOT NULL DEFAULT '',
    attributes STRING NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
)
ENGINE = OLAP
DUPLICATE KEY(project_id, trace_id, start_time)
DISTRIBUTED BY HASH(trace_id) BUCKETS 8
PROPERTIES ("replication_num" = "1");

CREATE TABLE IF NOT EXISTS ${prefix}spans
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    span_id VARCHAR(64) NOT NULL,
    start_time DATETIME(3) NOT NULL,
    workspace_id VARCHAR(64) NOT NULL DEFAULT 'default',
    parent_span_id VARCHAR(64) NULL,
    name VARCHAR(256) NOT NULL,
    kind VARCHAR(16) NOT NULL DEFAULT 'other',
    status VARCHAR(16) NOT NULL DEFAULT 'ok',
    model VARCHAR(128) NOT NULL DEFAULT '',
    end_time DATETIME(3) NULL,
    duration_ms DOUBLE NOT NULL DEFAULT '0',
    input_tokens BIGINT NOT NULL DEFAULT '0',
    output_tokens BIGINT NOT NULL DEFAULT '0',
    cost DOUBLE NOT NULL DEFAULT '0',
    attributes STRING NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
)
ENGINE = OLAP
DUPLICATE KEY(project_id, trace_id, span_id, start_time)
DISTRIBUTED BY HASH(trace_id) BUCKETS 8
PROPERTIES ("replication_num" = "1");

CREATE TABLE IF NOT EXISTS ${prefix}events
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    timestamp DATETIME(3) NOT NULL,
    span_id VARCHAR(64) NULL,
    name VARCHAR(256) NOT NULL,
    level VARCHAR(16) NOT NULL DEFAULT 'info',
    payload STRING NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
)
ENGINE = OLAP
DUPLICATE KEY(project_id, trace_id, timestamp)
DISTRIBUTED BY HASH(trace_id) BUCKETS 8
PROPERTIES ("replication_num" = "1");

CREATE TABLE IF NOT EXISTS ${prefix}metric_points
(
    project_id VARCHAR(64) NOT NULL,
    metric VARCHAR(128) NOT NULL,
    granularity VARCHAR(16) NOT NULL,
    window_start DATETIME(3) NOT NULL,
    window_end DATETIME(3) NOT NULL,
    dims VARCHAR(4096) NOT NULL DEFAULT '',
    value DOUBLE NOT NULL,
    unit VARCHAR(32) NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
)
ENGINE = OLAP
UNIQUE KEY(project_id, metric, granularity, window_start)
DISTRIBUTED BY HASH(metric) BUCKETS 8
PROPERTIES ("replication_num" = "1");

CREATE TABLE IF NOT EXISTS ${prefix}eval_samples
(
    project_id VARCHAR(64) NOT NULL,
    dataset_id VARCHAR(64) NOT NULL,
    sample_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NULL,
    input_ref VARCHAR(512) NOT NULL DEFAULT '',
    expected_ref VARCHAR(512) NOT NULL DEFAULT '',
    metadata STRING NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
)
ENGINE = OLAP
UNIQUE KEY(project_id, dataset_id, sample_id)
DISTRIBUTED BY HASH(dataset_id) BUCKETS 8
PROPERTIES ("replication_num" = "1");

CREATE TABLE IF NOT EXISTS ${prefix}scores
(
    project_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64) NOT NULL,
    score_id VARCHAR(64) NOT NULL,
    span_id VARCHAR(64) NULL,
    eval_run_id VARCHAR(64) NOT NULL DEFAULT '',
    evaluator VARCHAR(128) NOT NULL,
    score DOUBLE NOT NULL,
    label VARCHAR(128) NOT NULL DEFAULT '',
    rationale STRING NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
)
ENGINE = OLAP
UNIQUE KEY(project_id, trace_id, score_id)
DISTRIBUTED BY HASH(trace_id) BUCKETS 8
PROPERTIES ("replication_num" = "1");
